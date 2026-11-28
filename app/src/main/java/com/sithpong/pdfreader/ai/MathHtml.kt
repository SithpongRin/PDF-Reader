package com.sithpong.pdfreader.ai

/**
 * Math in AI answers.
 *  - [toHtml]: Markdown + LaTeX ($…$, $$…$$, \(…\), \[…\]) -> HTML rendered with the bundled KaTeX.
 *  - [preview]: a quick Unicode approximation used while the answer is still streaming.
 * All text from the model is HTML-escaped; formulas are read by KaTeX from textContent only.
 */
object MathHtml {

    private val DISPLAY = Regex("""\$\$(.+?)\$\$|\\\[(.+?)\\]""", RegexOption.DOT_MATCHES_ALL)
    private val INLINE = Regex("""\\\((.+?)\\\)|(?<![\\$\w])\$(?![\s$])([^$\n]+?)(?<![\s\\])\$(?![\d$])""")

    fun hasMath(text: String) = DISPLAY.containsMatchIn(text) || INLINE.containsMatchIn(text)

    // ------------------------------------------------------------------ HTML

    class Colors(val text: String, val secondary: String, val codeBg: String, val accent: String)

    fun toHtml(markdown: String, colors: Colors, textZoom: Int): String {
        val formulas = ArrayList<Pair<String, Boolean>>() // tex, display
        var s = markdown.replace("\r\n", "\n")
        s = DISPLAY.replace(s) { m ->
            formulas.add((m.groupValues[1].ifEmpty { m.groupValues[2] }).trim() to true)
            "\n\u0000${formulas.size - 1}\u0000\n"
        }
        s = INLINE.replace(s) { m ->
            formulas.add((m.groupValues[1].ifEmpty { m.groupValues[2] }).trim() to false)
            "\u0000${formulas.size - 1}\u0000"
        }
        var body = blocks(s)
        body = Regex("\u0000(\\d+)\u0000").replace(body) { m ->
            val (tex, display) = formulas[m.groupValues[1].toInt()]
            if (display) "<div class=\"md\">${escape(tex)}</div>" else "<span class=\"m\">${escape(tex)}</span>"
        }
        return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="katex/katex.min.css">
<style>
html,body{margin:0;padding:0;background:transparent}
body{color:${colors.text};font-family:sans-serif;font-size:${15.5f * textZoom / 100f}px;line-height:1.6;word-wrap:break-word;-webkit-text-size-adjust:none}
p{margin:0 0 .55em} h1,h2,h3,h4{font-size:1.12em;margin:.7em 0 .35em}
ul,ol{margin:.2em 0 .55em;padding-left:1.3em} li{margin:.15em 0}
code{background:${colors.codeBg};padding:.05em .3em;border-radius:4px;font-size:.92em}
pre{background:${colors.codeBg};padding:.7em;border-radius:8px;overflow-x:auto} pre code{background:none;padding:0}
hr{border:0;border-top:1px solid ${colors.secondary};opacity:.35;margin:.8em 0}
.md{overflow-x:auto;overflow-y:hidden;margin:.35em 0;padding:.1em 0}
.katex{font-size:1.08em} .katex-error{color:${colors.accent}}
</style></head><body>$body
<script src="katex/katex.min.js"></script>
<script>
document.querySelectorAll('.m,.md').forEach(function(el){
  try{katex.render(el.textContent,el,{displayMode:el.className==='md',throwOnError:false,strict:'ignore'});}catch(e){}
});
</script></body></html>"""
    }

    /** Line-based Markdown -> HTML blocks (headings, lists with nesting, code, rules, paragraphs). */
    private fun blocks(src: String): String {
        val out = StringBuilder()
        val lists = ArrayList<Pair<Int, String>>() // indent, "ul"/"ol"
        val para = ArrayList<String>()
        var inCode = false
        val code = StringBuilder()

        fun flushPara() {
            if (para.isNotEmpty()) {
                out.append("<p>").append(para.joinToString("<br>") { inline(it) }).append("</p>")
                para.clear()
            }
        }
        fun closeLists(toIndent: Int = -1) {
            while (lists.isNotEmpty() && lists.last().first > toIndent) {
                out.append("</li></").append(lists.removeAt(lists.size - 1).second).append('>')
            }
        }

        for (raw in src.split('\n')) {
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```")) {
                if (inCode) {
                    out.append("<pre><code>").append(escape(code.toString().trimEnd('\n'))).append("</code></pre>")
                    code.setLength(0)
                } else {
                    flushPara(); closeLists()
                }
                inCode = !inCode
                continue
            }
            if (inCode) { code.append(raw).append('\n'); continue }

            val indent = line.length - line.trimStart().length
            val t = line.trim()
            val bullet = Regex("""^[-*•+]\s+(.*)""").find(t)
            val number = Regex("""^\d+[.)]\s+(.*)""").find(t)
            when {
                t.isEmpty() -> { flushPara(); if (lists.isEmpty()) Unit }
                t.matches(Regex("""^#{1,6}\s+.*""")) -> {
                    flushPara(); closeLists()
                    out.append("<h3>").append(inline(t.trimStart('#').trim())).append("</h3>")
                }
                t == "---" || t == "***" || t == "___" -> { flushPara(); closeLists(); out.append("<hr>") }
                t.matches(Regex("^\u0000\\d+\u0000$")) -> { flushPara(); out.append(t) } // display formula
                bullet != null || number != null -> {
                    flushPara()
                    val type = if (bullet != null) "ul" else "ol"
                    val content = (bullet ?: number)!!.groupValues[1]
                    when {
                        lists.isEmpty() || indent > lists.last().first -> {
                            out.append('<').append(type).append("><li>")
                            lists.add(indent to type)
                        }
                        else -> {
                            closeLists(indent)
                            if (lists.isEmpty() || lists.last().first < indent) {
                                out.append('<').append(type).append("><li>")
                                lists.add(indent to type)
                            } else {
                                out.append("</li><li>")
                            }
                        }
                    }
                    out.append(inline(content))
                }
                lists.isNotEmpty() && indent > 0 -> out.append("<br>").append(inline(t)) // continuation of a list item
                else -> { closeLists(); para.add(t) }
            }
        }
        if (inCode) out.append("<pre><code>").append(escape(code.toString())).append("</code></pre>")
        flushPara()
        closeLists()
        return out.toString()
    }

    /** Escape, then **bold**, *italic*, `code` (formula placeholders pass through untouched). */
    private fun inline(text: String): String {
        var h = escape(text)
        h = Regex("`([^`]+)`").replace(h) { "<code>${it.groupValues[1]}</code>" }
        h = Regex("""\*\*\*(.+?)\*\*\*""").replace(h) { "<b><i>${it.groupValues[1]}</i></b>" }
        h = Regex("""\*\*(.+?)\*\*""").replace(h) { "<b>${it.groupValues[1]}</b>" }
        h = Regex("""(?<![\w*])\*(?!\s)([^*]+?)(?<!\s)\*(?![\w*])""").replace(h) { "<i>${it.groupValues[1]}</i>" }
        h = Regex("""(?<!\w)_(?!\s)([^_]+?)(?<!\s)_(?!\w)""").replace(h) { "<i>${it.groupValues[1]}</i>" }
        return h
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when (c) {
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '&' -> sb.append("&amp;")
            '"' -> sb.append("&quot;")
            '\'' -> sb.append("&#39;")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ streaming preview

    private val SYMBOLS = linkedMapOf(
        "\\times" to "×", "\\cdot" to "·", "\\div" to "÷", "\\pm" to "±", "\\mp" to "∓",
        "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠", "\\ne" to "≠",
        "\\approx" to "≈", "\\equiv" to "≡", "\\infty" to "∞", "\\to" to "→", "\\rightarrow" to "→",
        "\\Rightarrow" to "⇒", "\\Leftrightarrow" to "⇔", "\\in" to "∈", "\\notin" to "∉",
        "\\cup" to "∪", "\\cap" to "∩", "\\subset" to "⊂", "\\emptyset" to "∅", "\\forall" to "∀",
        "\\exists" to "∃", "\\int" to "∫", "\\sum" to "∑", "\\prod" to "∏", "\\partial" to "∂",
        "\\nabla" to "∇", "\\degree" to "°", "\\circ" to "°", "\\angle" to "∠", "\\perp" to "⊥",
        "\\parallel" to "∥", "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
        "\\Delta" to "Δ", "\\epsilon" to "ε", "\\theta" to "θ", "\\lambda" to "λ", "\\mu" to "μ",
        "\\pi" to "π", "\\rho" to "ρ", "\\sigma" to "σ", "\\Sigma" to "Σ", "\\phi" to "φ",
        "\\omega" to "ω", "\\Omega" to "Ω", "\\left" to "", "\\right" to "", "\\," to " ", "\\;" to " ",
        "\\quad" to "  ", "\\!" to "", "\\displaystyle" to "",
    )
    private val SUP = mapOf('0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶',
        '7' to '⁷', '8' to '⁸', '9' to '⁹', '+' to '⁺', '-' to '⁻', 'n' to 'ⁿ', 'x' to 'ˣ', 'i' to 'ⁱ')

    /** Readable plain-text version of the formulas (no layout), for the live streaming view. */
    fun preview(markdown: String): String {
        fun tex(t: String): String {
            var s = t
            repeat(3) { // nested \frac / \sqrt, innermost first
                s = Regex("""\\[dt]?frac\{([^{}]*)\}\{([^{}]*)\}""").replace(s) { "(${it.groupValues[1]})/(${it.groupValues[2]})" }
                s = Regex("""\\sqrt\{([^{}]*)\}""").replace(s) { "√(${it.groupValues[1]})" }
                s = Regex("""\\(?:vec|overrightarrow)\{([^{}]*)\}""").replace(s) { it.groupValues[1] + "\u20D7" }
                s = Regex("""\\(?:text|mathrm|mathbf|operatorname)\{([^{}]*)\}""").replace(s) { it.groupValues[1] }
            }
            for ((k, v) in SYMBOLS) s = Regex(Regex.escape(k) + "(?![A-Za-z])").replace(s, Regex.escapeReplacement(v))
            s = Regex("""\^\{([^{}]*)\}|\^(.)""").replace(s) { m ->
                val inner = m.groupValues[1].ifEmpty { m.groupValues[2] }
                if (inner.all { it in SUP }) inner.map { SUP[it] }.joinToString("") else "^($inner)"
            }
            s = Regex("""_\{([^{}]*)\}""").replace(s) { "_" + it.groupValues[1] }
            return s.replace("{", "").replace("}", "")
        }
        var out = DISPLAY.replace(markdown) { "\n" + tex(it.groupValues[1].ifEmpty { it.groupValues[2] }).trim() + "\n" }
        out = INLINE.replace(out) { tex(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
        return out
    }
}
