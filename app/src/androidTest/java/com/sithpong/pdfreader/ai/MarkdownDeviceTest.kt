package com.sithpong.pdfreader.ai

import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Renders Markdown into a selectable TextView (like the chat bubble) for every prefix of an
 * answer, the way streaming does. Paragraph spans placed wrongly would throw here.
 */
@RunWith(AndroidJUnit4::class)
class MarkdownDeviceTest {

    private val answer = """
        # សេចក្តីសង្ខេប
        The document explains **temperature** and *heat*.

        - Point one with `code`
        - Point two ***very important***
          - nested point
        1. First step
        2. Second step: 2*3 + 4*5 and my_var_name

        ```
        val x = 1
        ```
        ---
        Last line

    """.trimIndent()

    @Test fun everyStreamingPrefixRenders() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        var rendered = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val tv = TextView(ctx).apply { setTextIsSelectable(true) }
            for (end in 1..answer.length) {
                tv.text = Markdown.render(answer.substring(0, end), 0x22000000, 3f)
                rendered++
            }
            val text = tv.text.toString()
            assertTrue("math stays: $text", text.contains("2*3 + 4*5"))
            assertTrue("snake_case stays: $text", text.contains("my_var_name"))
            assertTrue("bold italic markers removed: $text", !text.contains("***"))
        }
        assertTrue(rendered == answer.length)
    }
}
