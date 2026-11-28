package com.sithpong.pdfreader.ai

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.BulletSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * Renders the Markdown that Gemini writes (headings, bold, italic, code, bullet and numbered
 * lists, code blocks) into styled text for a TextView. Small and forgiving on purpose.
 */
object Markdown {

    fun render(src: String, codeBg: Int, density: Float): CharSequence {
        val out = SpannableStringBuilder()
        val lines = src.replace("\r\n", "\n").split('\n')
        var inCode = false
        val indent = (14 * density).toInt()
        for ((index, raw) in lines.withIndex()) {
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```")) {
                inCode = !inCode
                continue
            }
            val start = out.length
            when {
                inCode -> {
                    out.append(line)
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(codeBg), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                HEADING.matches(line) -> {
                    val level = line.takeWhile { it == '#' }.length
                    inline(out, line.drop(level).trim(), codeBg)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(if (level <= 2) 1.18f else 1.08f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                BULLET.matches(line) -> {
                    val depth = line.takeWhile { it == ' ' }.length / 2
                    inline(out, line.trimStart().drop(2), codeBg)
                    out.setSpan(LeadingMarginSpan.Standard(indent * depth), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BulletSpan(indent / 2), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                NUMBERED.matches(line) -> {
                    val depth = line.takeWhile { it == ' ' }.length / 2
                    inline(out, line.trimStart(), codeBg)
                    out.setSpan(LeadingMarginSpan.Standard(indent * depth + indent / 3), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.trim() == "---" || line.trim() == "***" -> out.append("────────")
                else -> inline(out, line, codeBg)
            }
            if (index < lines.size - 1) out.append('\n')
        }
        // Trim trailing blank lines.
        while (out.isNotEmpty() && out[out.length - 1] == '\n') out.delete(out.length - 1, out.length)
        return out
    }

    /** **bold**, *italic* / _italic_, `code`. */
    private fun inline(out: SpannableStringBuilder, text: String, codeBg: Int) {
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 2) {
                        val s = out.length
                        inline(out, text.substring(i + 2, end), codeBg)
                        out.setSpan(StyleSpan(Typeface.BOLD), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                        continue
                    }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i + 1) {
                        val s = out.length
                        out.append(text, i + 1, end)
                        out.setSpan(TypefaceSpan("monospace"), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(BackgroundColorSpan(codeBg), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                        continue
                    }
                }
                (text[i] == '*' || text[i] == '_') && i + 1 < text.length && text[i + 1] != ' ' -> {
                    val mark = text[i]
                    val end = text.indexOf(mark, i + 1)
                    // "_" inside words (snake_case) is not italic.
                    val wordInside = mark == '_' && i > 0 && text[i - 1].isLetterOrDigit()
                    if (end > i + 1 && !wordInside) {
                        val s = out.length
                        out.append(text, i + 1, end)
                        out.setSpan(StyleSpan(Typeface.ITALIC), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                        continue
                    }
                }
            }
            out.append(text[i])
            i++
        }
    }

    private val HEADING = Regex("""^#{1,6}\s+.*""")
    private val BULLET = Regex("""^\s*[-*•]\s+.*""")
    private val NUMBERED = Regex("""^\s*\d+[.)]\s+.*""")
}
