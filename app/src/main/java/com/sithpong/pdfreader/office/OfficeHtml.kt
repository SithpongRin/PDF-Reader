package com.sithpong.pdfreader.office

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.util.zip.ZipFile

/** Helpers shared by the Word and Excel converters. */
object OfficeHtml {

    class Result(val html: String, val truncated: Boolean)

    fun page(body: String, css: String): String =
        "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<style>body{font-family:sans-serif;-webkit-text-size-adjust:100%;word-wrap:break-word}$css</style>" +
            "</head><body><div class=\"doc\">$body</div></body></html>"

    /**
     * Plain text of a converted document for the AI: paragraphs on their own lines, table cells
     * separated by tabs and rows by new lines (so spreadsheets stay readable), images dropped.
     */
    fun toPlainText(html: String, maxChars: Int = 400_000): String {
        var s = html.substringAfter("<body>", html).substringBefore("</body>")
        s = s.replace(Regex("<img[^>]*>"), "")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|h[1-6]|div|tr|table)>"), "\n")
            .replace(Regex("(?i)</t[dh]>"), "\t")
            .replace(Regex("<[^>]+>"), "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&emsp;", "\t").replace("&ensp;", " ").replace("&nbsp;", " ").replace("&amp;", "&")
        s = s.lines().joinToString("\n") { it.trimEnd() }.replace(Regex("\n{3,}"), "\n\n").trim()
        return if (s.length > maxChars) s.take(maxChars) + "\n…(document cut here)" else s
    }

    fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when (c) {
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '&' -> sb.append("&amp;")
            '"' -> sb.append("&quot;")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    /** Relationship id -> target, from a *.rels part. */
    fun readRels(zip: ZipFile, path: String): Map<String, String> {
        val entry = zip.getEntry(path) ?: return emptyMap()
        val map = HashMap<String, String>()
        zip.getInputStream(entry).use { input ->
            val p = newParser(input)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name.endsWith("Relationship")) {
                    val id = p.getAttributeValue(null, "Id")
                    val target = p.getAttributeValue(null, "Target")
                    val mode = p.getAttributeValue(null, "TargetMode")
                    if (id != null && target != null && mode != "External") map[id] = target
                }
            }
        }
        return map
    }

    /** Resolve a relationship target like "media/a.png", "../media/a.png" or "/xl/a.xml" against [baseDir]. */
    fun resolve(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val parts = ArrayList(baseDir.trimEnd('/').split('/').filter { it.isNotEmpty() })
        for (seg in target.split('/')) when (seg) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts.add(seg)
        }
        return parts.joinToString("/")
    }

    /** Reads at most [limit] bytes; returns null if the stream is longer. */
    fun readCapped(input: java.io.InputStream, limit: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun imageMime(path: String): String? = when (path.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "webp" -> "image/webp"
        else -> null // emf/wmf/tiff cannot be shown in a web view
    }

    fun newParser(input: java.io.InputStream): XmlPullParser =
        XmlPullParserFactory.newInstance().newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(input, "UTF-8")
        }
}
