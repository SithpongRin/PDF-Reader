package com.sithpong.pdfreader.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathHtmlTest {

    private val colors = MathHtml.Colors("#000", "#666", "#eee", "#f00")
    private fun body(md: String) = MathHtml.toHtml(md, colors, 100).substringAfter("<body>").substringBefore("<script")

    @Test fun detectsMath() {
        assertTrue(MathHtml.hasMath("អេលីប៖ \$c^2 = a^2 - b^2\$"))
        assertTrue(MathHtml.hasMath("\$\$\\frac{n!}{(n-r)!}\$\$"))
        assertTrue(MathHtml.hasMath("\\(x+1\\)"))
        assertFalse(MathHtml.hasMath("It costs \$5 and \$10."))
        assertFalse(MathHtml.hasMath("plain text"))
    }

    @Test fun inlineAndDisplayFormulas() {
        val b = body("Ellipse: \$e = \\frac{c}{a} < 1\$ (page 202)\n\n\$\$P(n,r) = \\frac{n!}{(n-r)!}\$\$")
        assertTrue(b, b.contains("<span class=\"m\">e = \\frac{c}{a} &lt; 1</span>"))
        assertTrue(b, b.contains("<div class=\"md\">P(n,r) = \\frac{n!}{(n-r)!}</div>"))
    }

    @Test fun markdownInsideFormulaIsNotTouched() {
        // "*" and "_" inside math must not become italic.
        val b = body("Area \$a*b*c\$ and \$x_1 + x_2\$")
        assertTrue(b, b.contains(">a*b*c<"))
        assertTrue(b, b.contains(">x_1 + x_2<"))
    }

    @Test fun escapesHtmlFromTheModel() {
        val b = body("<script>alert(1)</script> **bold** \$<b>\$")
        assertFalse(b, b.contains("<script>"))
        assertTrue(b, b.contains("&lt;script&gt;"))
        assertTrue(b, b.contains("<b>bold</b>"))
        assertTrue(b, b.contains("<span class=\"m\">&lt;b&gt;</span>"))
    }

    @Test fun nestedLists() {
        val b = body("* Conics:\n    * Ellipse \$e<1\$\n    * Hyperbola\n* Vectors")
        assertEquals(2, Regex("<ul>").findAll(b).count())
        assertTrue(b, b.indexOf("Hyperbola") < b.indexOf("Vectors"))
    }

    @Test fun previewIsReadable() {
        assertEquals("e = (c)/(a) < 1", MathHtml.preview("\$e = \\frac{c}{a} < 1\$"))
        assertEquals("c² = a² - b²", MathHtml.preview("\$c^2 = a^2 - b^2\$"))
        assertEquals("u\u20D7 × v\u20D7", MathHtml.preview("\$\\vec{u} \\times \\vec{v}\$"))
        assertEquals("0 ≤ P(A) ≤ 1", MathHtml.preview("\$0 \\le P(A) \\le 1\$"))
    }
}
