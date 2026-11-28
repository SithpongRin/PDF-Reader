package com.sithpong.pdfreader.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiCurateTest {

    private fun m(id: String) = GeminiClient.Model("models/$id", id, "")

    private val all = listOf(
        m("gemini-2.0-flash"), m("gemini-2.5-flash"), m("gemini-2.5-flash-lite"), m("gemini-2.5-pro"),
        m("gemini-3.8-flash"), m("gemini-3.8-flash-preview-11-2026"), m("gemini-3.8-flash-001"),
        m("gemini-3.7-flash-lite"), m("gemini-3.9-pro-preview"), m("gemini-3.5-pro"),
        m("gemini-flash-latest"), m("gemini-exp-1206"), m("gemini-1.5-flash"),
    )

    @Test fun keepsNewestStableFlashLiteAndPro() {
        val names = GeminiClient.curate(all).map { it.name.removePrefix("models/") }
        assertEquals(listOf("gemini-3.8-flash", "gemini-3.7-flash-lite", "gemini-3.5-pro"), names)
    }

    @Test fun skipsModelsThatFailedBefore() {
        val names = GeminiClient.curate(all, setOf("models/gemini-3.8-flash")).map { it.name.removePrefix("models/") }
        assertEquals("gemini-3.8-flash-001", names.first())
    }

    @Test fun usesPreviewOnlyWhenNoStableExists() {
        val names = GeminiClient.curate(listOf(m("gemini-4.0-flash-preview"), m("gemini-2.5-flash-lite")))
            .map { it.name.removePrefix("models/") }
        assertEquals(listOf("gemini-4.0-flash-preview", "gemini-2.5-flash-lite"), names)
    }
}
