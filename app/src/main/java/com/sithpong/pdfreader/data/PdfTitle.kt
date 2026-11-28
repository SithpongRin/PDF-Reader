package com.sithpong.pdfreader.data

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the document title stored inside a PDF: the /Title of the Info dictionary that the
 * trailer points to (not bookmark/outline titles). Used when the file name is meaningless,
 * e.g. Telegram's "5_607811642829204037.pdf". Best effort: null when not found.
 */
object PdfTitle {

    /** File names that carry no meaning (Telegram, WhatsApp, download managers…). */
    fun looksMeaningless(name: String): Boolean {
        val base = name.substringBeforeLast('.')
        return Regex("""\d+_\d+""").matches(base) ||          // Telegram: 5_607811642829204037
            Regex("""[0-9a-fA-F-]{16,}""").matches(base) ||   // hashes / UUIDs
            Regex("""(document|file|download)(\s*\(\d+\))?""", RegexOption.IGNORE_CASE).matches(base)
    }

    fun read(file: File): String? = try {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val chunk = 256 * 1024L
            val tail = readRange(raf, maxOf(0L, len - chunk), minOf(chunk, len))
            val head = if (len > chunk) readRange(raf, 0, chunk) else ""
            // The newest trailer (incremental updates append new ones) names the Info object.
            val ref = INFO_REF.findAll(tail).lastOrNull() ?: INFO_REF.findAll(head).lastOrNull() ?: return null
            val num = ref.groupValues[1]
            val gen = ref.groupValues[2]
            val dict = objectBody(tail, num, gen) ?: objectBody(head, num, gen) ?: return null
            titleIn(dict)?.let { clean(it) }
        }
    } catch (_: Exception) {
        null
    }

    private val INFO_REF = Regex("""/Info\s+(\d+)\s+(\d+)\s+R""")

    /** Text of "num gen obj … endobj" (the last copy if updated). Null if it is not in [text]. */
    private fun objectBody(text: String, num: String, gen: String): String? {
        val start = Regex("""(?<![0-9])$num\s+$gen\s+obj""").findAll(text).lastOrNull() ?: return null
        val end = text.indexOf("endobj", start.range.last).takeIf { it > 0 } ?: text.length
        return text.substring(start.range.last + 1, end)
    }

    /** The /Title value inside an object body, decoded. */
    private fun titleIn(dict: String): String? {
        val key = Regex("""/Title(?![A-Za-z])""").find(dict) ?: return null
        var i = key.range.last + 1
        while (i < dict.length && dict[i].isWhitespace()) i++
        if (i >= dict.length) return null
        return when (dict[i]) {
            '(' -> decode(literal(dict, i))
            '<' -> {
                val end = dict.indexOf('>', i)
                if (end < 0) null else decode(hexBytes(dict.substring(i + 1, end)))
            }
            else -> null // indirect reference or other form: not supported
        }
    }

    /** PDF literal string starting at [open] ('('): balanced parentheses and escapes. */
    private fun literal(s: String, open: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var depth = 1
        var i = open + 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val n = s[i + 1]
                    when (n) {
                        'n' -> { out.write('\n'.code); i += 2 }
                        'r' -> { out.write('\r'.code); i += 2 }
                        't' -> { out.write('\t'.code); i += 2 }
                        'b' -> { out.write(8); i += 2 }
                        'f' -> { out.write(12); i += 2 }
                        '\r' -> i += if (i + 2 < s.length && s[i + 2] == '\n') 3 else 2 // line continuation (CRLF or CR)
                        '\n' -> i += 2
                        in '0'..'7' -> {
                            var j = i + 1
                            var v = 0
                            while (j < s.length && j < i + 4 && s[j] in '0'..'7') { v = v * 8 + (s[j] - '0'); j++ }
                            out.write(v and 0xFF); i = j
                        }
                        else -> { out.write(n.code and 0xFF); i += 2 }
                    }
                }
                c == '(' -> { depth++; out.write(c.code); i++ }
                c == ')' -> {
                    depth--
                    if (depth == 0) break
                    out.write(c.code); i++
                }
                else -> { out.write(c.code and 0xFF); i++ }
            }
        }
        return out.toByteArray()
    }

    private fun readRange(raf: RandomAccessFile, from: Long, count: Long): String {
        val buf = ByteArray(count.toInt())
        raf.seek(from)
        raf.readFully(buf)
        return String(buf, Charsets.ISO_8859_1)
    }

    private fun clean(raw: String): String? {
        var t = raw.replace('\u0000', ' ').trim()
        t = t.removePrefix("Microsoft Word - ").removePrefix("Microsoft PowerPoint - ").trim()
        t = t.removeSuffix(".docx").removeSuffix(".doc").removeSuffix(".pptx").trim()
        if (t.length < 2 || t.equals("untitled", ignoreCase = true)) return null
        if (t.none { it.isLetterOrDigit() }) return null
        return t.take(120)
    }

    private fun hexBytes(h: String): ByteArray {
        val clean = h.filter { it.isLetterOrDigit() }.let { if (it.length % 2 == 1) it + "0" else it }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toIntOrNull(16)?.toByte() ?: 0 }
    }

    /** UTF-16BE with BOM (Khmer titles), UTF-8 with BOM, else PDFDocEncoding (~Latin-1). */
    private fun decode(b: ByteArray): String = when {
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() ->
            String(b, 2, b.size - 2, Charsets.UTF_16BE)
        b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() ->
            String(b, 3, b.size - 3, Charsets.UTF_8)
        else -> String(b, Charsets.ISO_8859_1)
    }
}
