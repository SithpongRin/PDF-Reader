package com.sithpong.pdfreader.ai

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Loads an answer with formulas exactly like the chat does and checks KaTeX really rendered them. */
@RunWith(AndroidJUnit4::class)
class MathRenderDeviceTest {

    @Test fun katexRendersFormulas() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val md = "* អេលីប៖ \$c^2 = a^2 - b^2\$, \$e = \\frac{c}{a} < 1\$\n\n\$\$C(n,r) = \\frac{n!}{(n-r)!\\,r!}\$\$\n\n* \$\\vec{u} \\times \\vec{v}\$"
        val html = MathHtml.toHtml(md, MathHtml.Colors("#000", "#666", "#eee", "#f00"), 100)
        val done = CountDownLatch(1)
        var result = ""
        inst.runOnMainSync {
            val web = WebView(ctx)
            web.settings.javaScriptEnabled = true
            web.settings.allowFileAccess = false
            web.settings.blockNetworkLoads = true
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(
                        "(function(){return document.querySelectorAll('.katex').length+','+" +
                            "document.querySelectorAll('.katex-display').length+','+" +
                            "document.querySelectorAll('.katex-error').length+','+(typeof katex)})()"
                    ) { r -> result = r; done.countDown() }
                }
            }
            web.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null)
        }
        assertTrue("page did not finish", done.await(120, TimeUnit.SECONDS))
        // "4,1,0,object": 4 formulas rendered, 1 of them as a block, no errors, KaTeX loaded from assets.
        assertTrue("KaTeX result: $result", result.trim('"') == "4,1,0,object")
    }
}
