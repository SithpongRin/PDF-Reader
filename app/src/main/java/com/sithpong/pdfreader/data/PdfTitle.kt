package com.sithpong.pdfreader.data

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the document title stored inside a PDF (the /Title entry of the Info dictionary).
 * Used when the file name is meaningless, e.g. Telegram's "5_607811642829204037.pdf".
 * Best effort: returns null when the title is missing, compressed or useless.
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
            // The Info dictionary is usually near the end; in linearized files near the start.
            val tail = readRange(raf, maxOf(0L, len - chunk), minOf(chunk, len))
            val head = if (len > chunk) readRange(raf, 0, chunk) else ""
            find(tail) ?: find(head)
        }
    } catch (_: Exception) {
        null
    }

    private fun readRange(raf: RandomAccessFile, from: Long, count: Long): String {
        val buf = ByteArray(count.toInt())
        raf.seek(from)
        raf.readFully(buf)
        return String(buf, Charsets.ISO_8859_1)
    }

    private val literal = Regex("""/Title\s*\(((?:\\.|[^\\)])*)\)""", RegexOption.DOT_MATCHES_ALL)
    private val hex = Regex("""/Title\s*<([0-9A-Fa-f\s]*)>""")

    private fun find(text: String): String? {
        val candidates = ArrayList<String>()
        literal.findAll(text).forEach { candidates.add(decode(unescape(it.groupValues[1]))) }
        hex.findAll(text).forEach { candidates.add(decode(hexBytes(it.groupValues[1]))) }
        // The last one wins: incremental updates append newer Info dictionaries at the end.
        return candidates.asReversed().map { clean(it) }.firstOrNull { it != null }
    }

    private fun clean(raw: String): String? {
        var t = raw.replace('\u0000', ' ').trim()
        t = t.removePrefix("Microsoft Word - ").removePrefix("Microsoft PowerPoint - ").trim()
        t = t.removeSuffix(".docx").removeSuffix(".doc").removeSuffix(".pptx").trim()
        if (t.length < 2 || t.equals("untitled", ignoreCase = true)) return null
        if (t.none { it.isLetterOrDigit() }) return null
        return t.take(120)
    }

    /** PDF literal-string escapes -> raw bytes (as ISO-8859-1 chars). */
    private fun unescape(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i + 1 >= s.length) {
                out.write(c.code and 0xFF); i++; continue
            }
            val n = s[i + 1]
            when (n) {
                'n' -> { out.write('\n'.code); i += 2 }
                'r' -> { out.write('\r'.code); i += 2 }
                't' -> { out.write('\t'.code); i += 2 }
                'b' -> { out.write(8); i += 2 }
                'f' -> { out.write(12); i += 2 }
                '\r', '\n' -> { i += 2 } // line continuation
                in '0'..'7' -> {
                    var j = i + 1
                    var v = 0
                    while (j < s.length && j < i + 4 && s[j] in '0'..'7') { v = v * 8 + (s[j] - '0'); j++ }
                    out.write(v and 0xFF); i = j
                }
                else -> { out.write(n.code and 0xFF); i += 2 }
            }
        }
        return out.toByteArray()
    }

    private fun hexBytes(h: String): ByteArray {
        val clean = h.filter { !it.isWhitespace() }.let { if (it.length % 2 == 1) it + "0" else it }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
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
