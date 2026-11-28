package com.sithpong.pdfreader.ai

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.sithpong.pdfreader.R

/** Chat: the user's questions in small bubbles on the right, Gemini's answers as plain text. */
class ChatAdapter(
    private val onRetry: (Message) -> Unit,
    private val onChangeModel: () -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    class Message(val fromUser: Boolean, var text: String = "") {
        var progress: String? = null   // "Reading the document…", "Thinking…"
        var error: String? = null
        var quota = false              // error was "quota reached": suggest another model
        var done = false
        var retryShown = ""
        var retryPrompt = ""
        @Volatile var model: String? = null // model that actually answered
    }

    /** Turns "models/gemini-3.8-flash" into a label for the answer header. */
    var modelLabel: (String) -> String = { it.removePrefix("models/") }

    val messages = ArrayList<Message>()

    override fun getItemViewType(position: Int) = if (messages[position].fromUser) 0 else 1
    override fun getItemCount() = messages.size

    class UserHolder(v: View) : RecyclerView.ViewHolder(v) {
        val text: TextView = v.findViewById(R.id.text)
    }

    class AiHolder(v: View) : RecyclerView.ViewHolder(v) {
        val progressText: TextView = v.findViewById(R.id.progressText)
        val label: TextView = v.findViewById(R.id.aiLabel)
        val text: TextView = v.findViewById(R.id.text)
        val errorBox: View = v.findViewById(R.id.errorBox)
        val error: TextView = v.findViewById(R.id.error)
        val retry: View = v.findViewById(R.id.retry)
        val changeModel: View = v.findViewById(R.id.changeModel)
        val copy: View = v.findViewById(R.id.copy)
        val mathWeb: WebView = v.findViewById(R.id.mathWeb)
        var pulse: ObjectAnimator? = null
        var loadedText: String? = null

        init {
            mathWeb.setBackgroundColor(0)
            mathWeb.isVerticalScrollBarEnabled = false
            mathWeb.settings.apply {
                javaScriptEnabled = true   // KaTeX runs in the page; nothing is exposed to it
                allowFileAccess = false    // the bundled assets are still readable
                allowContentAccess = false
                blockNetworkLoads = true
                textZoom = 100
            }
            mathWeb.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun onPageFinished(view: WebView, url: String?) {
                    // Give the WebView exactly the height of its content (wrap_content is unreliable in lists).
                    view.evaluateJavascript("document.documentElement.scrollHeight") { value ->
                        val cssPx = value?.trim('"')?.toFloatOrNull() ?: return@evaluateJavascript
                        val lp = view.layoutParams
                        lp.height = (cssPx * view.resources.displayMetrics.density).toInt() + 2
                        view.layoutParams = lp
                    }
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 0) UserHolder(inf.inflate(R.layout.item_chat_user, parent, false))
        else AiHolder(inf.inflate(R.layout.item_chat_ai, parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val m = messages[position]
        if (holder is UserHolder) {
            holder.text.text = m.text
            return
        }
        val h = holder as AiHolder
        val ctx = h.itemView.context

        h.label.text = m.model?.let { modelLabel(it) } ?: "Gemini"
        val waiting = m.progress != null && m.text.isEmpty() && m.error == null
        h.progressText.visibility = if (waiting) View.VISIBLE else View.GONE
        h.progressText.text = m.progress ?: ""
        if (waiting) startPulse(h) else stopPulse(h)

        val math = m.text.isNotEmpty() && MathHtml.hasMath(m.text)
        val useWeb = math && m.done
        h.text.visibility = if (m.text.isNotEmpty() && !useWeb) View.VISIBLE else View.GONE
        h.mathWeb.visibility = if (useWeb) View.VISIBLE else View.GONE
        if (useWeb) {
            if (h.loadedText != m.text) {
                h.loadedText = m.text
                val html = MathHtml.toHtml(m.text, cssColors(ctx), (ctx.resources.configuration.fontScale * 100).toInt())
                h.mathWeb.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null)
            }
        } else if (m.text.isNotEmpty()) {
            // While streaming: readable formulas (a², (c)/(a), √x) until the answer is complete.
            val shown = if (math) MathHtml.preview(m.text) else m.text
            h.text.text = Markdown.render(shown, ctx.getColor(R.color.code_bg), ctx.resources.displayMetrics.density)
        }

        h.errorBox.visibility = if (m.error != null) View.VISIBLE else View.GONE
        h.error.text = m.error
        h.retry.setOnClickListener { onRetry(m) }
        h.changeModel.visibility = if (m.quota) View.VISIBLE else View.GONE
        h.changeModel.setOnClickListener { onChangeModel() }

        h.copy.visibility = if (m.done && m.text.isNotEmpty() && m.error == null) View.VISIBLE else View.GONE
        h.copy.setOnClickListener { copy(ctx, if (useWeb) m.text else h.text.text.toString()) }
    }

    private fun css(c: Int): String {
        val a = android.graphics.Color.alpha(c) / 255f
        return "rgba(${android.graphics.Color.red(c)},${android.graphics.Color.green(c)},${android.graphics.Color.blue(c)},$a)"
    }

    private fun cssColors(ctx: Context) = MathHtml.Colors(
        text = css(ctx.getColor(R.color.text)),
        secondary = css(ctx.getColor(R.color.text_secondary)),
        codeBg = css(ctx.getColor(R.color.code_bg)),
        accent = css(ctx.getColor(R.color.accent)),
    )

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is AiHolder) stopPulse(holder)
    }

    /** Soft fade in/out of "Thinking…" instead of a spinner. */
    private fun startPulse(h: AiHolder) {
        if (h.pulse?.isRunning == true) return
        h.pulse = ObjectAnimator.ofFloat(h.progressText, View.ALPHA, 1f, 0.35f).apply {
            duration = 700
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopPulse(h: AiHolder) {
        h.pulse?.cancel()
        h.pulse = null
        h.progressText.alpha = 1f
    }

    private fun copy(ctx: Context, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AI answer", text))
        Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
    }
}
