package com.sithpong.pdfreader.office

import org.xmlpull.v1.XmlPullParser
import java.math.BigDecimal
import java.math.MathContext
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipFile

/**
 * Converts an Excel .xlsx file into HTML tables, one per sheet, with sheet links at the top.
 * Supports shared/inline strings, numbers, booleans, dates, percentages and merged cells.
 */
object XlsxToHtml {

    private const val MAX_ROWS = 3000
    private const val MAX_COLS = 80
    private const val MAX_HTML = 8_000_000

    private class Sheet(val name: String, val path: String)
    private class Merge(val r1: Int, val c1: Int, val r2: Int, val c2: Int)

    fun convert(zip: ZipFile): OfficeHtml.Result {
        val sheets = readSheets(zip)
        val strings = readSharedStrings(zip)
        val dateStyles = readDateStyles(zip)
        val body = StringBuilder()
        var truncated = false

        if (sheets.size > 1) {
            body.append("<div class=\"tabs\">")
            sheets.forEachIndexed { i, s -> body.append("<a href=\"#s$i\">${OfficeHtml.escape(s.name)}</a>") }
            body.append("</div>")
        }
        sheets.forEachIndexed { i, sheet ->
            // Keep the whole page small enough for the web view (many big sheets).
            if (body.length > MAX_HTML) {
                truncated = true
                return@forEachIndexed
            }
            body.append("<h3 id=\"s$i\">${OfficeHtml.escape(sheet.name)}</h3>")
            val entry = zip.getEntry(sheet.path)
            if (entry == null) {
                body.append("<p>(empty)</p>")
                return@forEachIndexed
            }
            truncated = zip.getInputStream(entry).use { renderSheet(it, strings, dateStyles, body) } || truncated
        }
        if (sheets.isEmpty()) body.append("<p>(no sheets)</p>")
        return OfficeHtml.Result(OfficeHtml.page(body.toString(), XLS_CSS), truncated)
    }

    private fun readSheets(zip: ZipFile): List<Sheet> {
        val rels = OfficeHtml.readRels(zip, "xl/_rels/workbook.xml.rels")
        val entry = zip.getEntry("xl/workbook.xml") ?: throw IllegalArgumentException("Not an Excel workbook")
        val list = ArrayList<Sheet>()
        zip.getInputStream(entry).use { input ->
            val p = OfficeHtml.newParser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name.endsWith("sheet") && !p.name.endsWith("Sheets")) {
                    val name = p.getAttributeValue(null, "name") ?: "Sheet"
                    val rid = p.getAttributeValue(null, "r:id") ?: continue
                    val target = rels[rid] ?: continue
                    list.add(Sheet(name, OfficeHtml.resolve("xl/", target)))
                }
            }
        }
        return list
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val list = ArrayList<String>()
        zip.getInputStream(entry).use { input ->
            val p = OfficeHtml.newParser(input)
            val cur = StringBuilder()
            var inT = false
            var inPhonetic = false
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> when (local(p.name)) {
                        "si" -> cur.setLength(0)
                        "t" -> inT = true
                        "rPh" -> inPhonetic = true
                    }
                    XmlPullParser.TEXT -> if (inT && !inPhonetic) cur.append(p.text)
                    XmlPullParser.END_TAG -> when (local(p.name)) {
                        "t" -> inT = false
                        "rPh" -> inPhonetic = false
                        "si" -> list.add(cur.toString())
                    }
                }
            }
        }
        return list
    }

    /** Style index -> true if that cell style shows numbers as dates. */
    private fun readDateStyles(zip: ZipFile): BooleanArray {
        val entry = zip.getEntry("xl/styles.xml") ?: return BooleanArray(0)
        val customDate = HashSet<Int>()
        val xfFormats = ArrayList<Int>()
        zip.getInputStream(entry).use { input ->
            val p = OfficeHtml.newParser(input)
            var inCellXfs = false
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG) when (local(p.name)) {
                    "numFmt" -> {
                        val id = p.getAttributeValue(null, "numFmtId")?.toIntOrNull()
                        val code = p.getAttributeValue(null, "formatCode") ?: ""
                        if (id != null && isDateCode(code)) customDate.add(id)
                    }
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) xfFormats.add(p.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0)
                } else if (p.eventType == XmlPullParser.END_TAG && local(p.name) == "cellXfs") inCellXfs = false
            }
        }
        return BooleanArray(xfFormats.size) { i ->
            val id = xfFormats[i]
            id in 14..22 || id in 45..47 || id in customDate
        }
    }

    private fun isDateCode(code: String): Boolean {
        val c = code.replace(Regex("\"[^\"]*\"|\\[[^]]*]"), "").lowercase()
        return (c.contains('d') || c.contains('y') || c.contains("mm") || c.contains('h')) && !c.contains('#') && !c.contains('0')
    }

    /** Returns true if rows or columns were cut off. */
    private fun renderSheet(
        input: java.io.InputStream,
        strings: List<String>,
        dateStyles: BooleanArray,
        out: StringBuilder,
    ): Boolean {
        val cells = HashMap<Long, String>()
        val merges = ArrayList<Merge>()
        var maxRow = -1
        var maxCol = -1
        var truncated = false

        val p = OfficeHtml.newParser(input)
        var ref = ""
        var type = ""
        var style = 0
        val value = StringBuilder()
        var inValue = false
        var nextRow = -1
        var nextCol = 0
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (local(p.name)) {
                    "row" -> {
                        // "r" is optional: without it the row is simply the next one.
                        nextRow = p.getAttributeValue(null, "r")?.toIntOrNull()?.minus(1) ?: (nextRow + 1)
                        nextCol = 0
                    }
                    "c" -> {
                        ref = p.getAttributeValue(null, "r") ?: ""
                        type = p.getAttributeValue(null, "t") ?: "n"
                        style = p.getAttributeValue(null, "s")?.toIntOrNull() ?: 0
                        value.setLength(0)
                    }
                    "v", "t" -> inValue = true
                    "mergeCell" -> parseRange(p.getAttributeValue(null, "ref"))?.let { merges.add(it) }
                }
                XmlPullParser.TEXT -> if (inValue) value.append(p.text)
                XmlPullParser.END_TAG -> when (local(p.name)) {
                    "v", "t" -> inValue = false
                    "c" -> {
                        val (r, c) = if (ref.isNotEmpty()) parseRef(ref) else nextRow.coerceAtLeast(0) to nextCol
                        nextRow = r; nextCol = c + 1
                        if (r < 0 || c < 0) {
                            // malformed reference: ignore the cell
                        } else if (r >= MAX_ROWS || c >= MAX_COLS) {
                            truncated = true
                        } else {
                            val text = format(type, value.toString(), style, strings, dateStyles)
                            if (text.isNotEmpty()) {
                                cells[key(r, c)] = text
                                if (r > maxRow) maxRow = r
                                if (c > maxCol) maxCol = c
                            }
                        }
                    }
                }
            }
        }
        // Merged areas also stretch the table.
        for (m in merges) {
            if (m.r1 < MAX_ROWS && m.c1 < MAX_COLS) {
                maxRow = maxOf(maxRow, minOf(m.r2, MAX_ROWS - 1))
                maxCol = maxOf(maxCol, minOf(m.c2, MAX_COLS - 1))
            }
        }
        if (maxRow < 0) {
            out.append("<p class=\"empty\">(empty sheet)</p>")
            return truncated
        }

        // Map each merge's top-left cell to its span, and mark covered cells.
        val spanAt = HashMap<Long, Merge>()
        val covered = HashSet<Long>()
        for (m in merges) {
            if (m.r1 > maxRow || m.c1 > maxCol) continue
            spanAt[key(m.r1, m.c1)] = m
            for (r in m.r1..minOf(m.r2, maxRow)) for (c in m.c1..minOf(m.c2, maxCol)) {
                if (r != m.r1 || c != m.c1) covered.add(key(r, c))
            }
        }

        out.append("<div class=\"tw\"><table><thead><tr><th class=\"corner\"></th>")
        for (c in 0..maxCol) out.append("<th>").append(colName(c)).append("</th>")
        out.append("</tr></thead><tbody>")
        for (r in 0..maxRow) {
            out.append("<tr><th>").append(r + 1).append("</th>")
            for (c in 0..maxCol) {
                val k = key(r, c)
                if (k in covered) continue
                val m = spanAt[k]
                out.append("<td")
                if (m != null) {
                    val cs = minOf(m.c2, maxCol) - m.c1 + 1
                    val rs = minOf(m.r2, maxRow) - m.r1 + 1
                    if (cs > 1) out.append(" colspan=\"").append(cs).append('"')
                    if (rs > 1) out.append(" rowspan=\"").append(rs).append('"')
                }
                val v = cells[k]
                if (v != null && isNumeric(v)) out.append(" class=\"n\"")
                out.append('>')
                if (v != null) out.append(OfficeHtml.escape(v).replace("\n", "<br>"))
                out.append("</td>")
            }
            out.append("</tr>")
        }
        out.append("</tbody></table></div>")
        return truncated
    }

    private fun format(type: String, raw: String, style: Int, strings: List<String>, dateStyles: BooleanArray): String {
        if (raw.isEmpty()) return ""
        return when (type) {
            "s" -> raw.trim().toIntOrNull()?.let { strings.getOrNull(it) } ?: ""
            "inlineStr", "str" -> raw
            "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
            "e" -> raw
            "d" -> raw.substringBefore('T')
            else -> {
                val num = raw.trim().toDoubleOrNull() ?: return raw
                if (style in dateStyles.indices && dateStyles[style]) excelDate(num) else number(raw.trim())
            }
        }
    }

    private fun number(raw: String): String = try {
        BigDecimal(raw).round(MathContext(15)).stripTrailingZeros().toPlainString()
    } catch (_: Exception) {
        raw
    }

    /** Excel serial date (days since 1899-12-30) -> yyyy-MM-dd [HH:mm]. */
    private fun excelDate(serial: Double): String {
        if (serial in 0.0..0.99999) {
            // Time only (e.g. 0.5 = 12:00).
            val minutes = Math.round(serial * 24 * 60).toInt()
            return "%02d:%02d".format(Locale.US, minutes / 60 % 24, minutes % 60)
        }
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(1899, Calendar.DECEMBER, 30)
        val days = serial.toLong()
        cal.add(Calendar.DAY_OF_MONTH, days.toInt())
        val minutes = Math.round((serial - days) * 24 * 60).toInt()
        cal.add(Calendar.MINUTE, minutes)
        // Locale.US: always ASCII digits, whatever the phone language.
        val date = "%04d-%02d-%02d".format(Locale.US, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        return if (minutes > 0) date + " %02d:%02d".format(Locale.US, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)) else date
    }

    private fun isNumeric(s: String) = s.isNotEmpty() && s.all { it.isDigit() || it == '.' || it == '-' || it == 'E' }

    private fun key(r: Int, c: Int): Long = (r.toLong() shl 20) or c.toLong()

    private fun local(name: String) = name.substringAfter(':')

    /** "B12" -> (11, 1) */
    private fun parseRef(ref: String): Pair<Int, Int> {
        var col = 0
        var i = 0
        while (i < ref.length && ref[i].isLetter()) {
            col = col * 26 + (ref[i].uppercaseChar() - 'A' + 1)
            i++
        }
        val row = ref.substring(i).toIntOrNull() ?: 1
        return (row - 1) to (col - 1)
    }

    private fun parseRange(ref: String?): Merge? {
        val parts = ref?.split(':') ?: return null
        if (parts.size != 2) return null
        val (r1, c1) = parseRef(parts[0])
        val (r2, c2) = parseRef(parts[1])
        return Merge(minOf(r1, r2), minOf(c1, c2), maxOf(r1, r2), maxOf(c1, c2))
    }

    private fun colName(c: Int): String {
        var n = c + 1
        val sb = StringBuilder()
        while (n > 0) {
            val m = (n - 1) % 26
            sb.insert(0, ('A' + m))
            n = (n - 1) / 26
        }
        return sb.toString()
    }

    private const val XLS_CSS = """
        body{margin:0;padding:8px;background:#fff;color:#111}
        .tabs{position:sticky;top:0;background:#fff;padding:6px 0;z-index:3;white-space:nowrap;overflow-x:auto}
        .tabs a{display:inline-block;margin-right:6px;padding:6px 12px;border-radius:16px;background:#ecf6ef;color:#1d6f42;text-decoration:none;font-size:14px}
        h3{margin:14px 0 6px;color:#1d6f42}
        .tw{overflow:auto;max-width:100%}
        table{border-collapse:collapse;font-size:13px}
        th{background:#f1f1f4;color:#666;font-weight:normal;border:1px solid #d6d6dc;padding:3px 6px;position:sticky;top:0}
        tbody th{position:sticky;left:0;top:auto;text-align:right}
        th.corner{left:0;z-index:2}
        td{border:1px solid #dcdce2;padding:3px 6px;white-space:nowrap;max-width:320px;overflow:hidden;text-overflow:ellipsis}
        td.n{text-align:right}
        .empty{color:#888}
    """
}
